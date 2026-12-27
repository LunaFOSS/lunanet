package com.lunanet.app

import android.app.KeyguardManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.unit.dp

internal enum class SettingsPage(val title: String, val icon: ImageVector) {
    TRUST("Trusted networks", Icons.Outlined.Wifi),
    PROFILES("Profiles and automation", Icons.Outlined.Schedule),
    PROTECTION("Stay protected", Icons.Outlined.Security),
    HISTORY("Activity settings", Icons.Outlined.History),
    PERMISSIONS("Permissions and app lock", Icons.Outlined.Lock),
    APPEARANCE("Appearance", Icons.Outlined.Palette),
    SNAPSHOTS("Configuration history", Icons.Outlined.Restore),
    TRANSFER("Export and import", Icons.AutoMirrored.Outlined.CompareArrows),
    ABOUT("About", Icons.Outlined.Info),
}

private class Setting(val page: SettingsPage, val label: String, aliases: String) {
    val index = searchable("${page.title} $label $aliases")
}

private fun searchable(text: String) = text.lowercase().filter { it.isLetterOrDigit() || it == ' ' }

private fun availableSettings(
    secure: Boolean, customTheme: Boolean, historyReady: Boolean, canClear: Boolean, hasCaptures: Boolean,
) = buildList {
    fun add(page: SettingsPage, label: String, aliases: String = "") = add(Setting(page, label, aliases))
    add(SettingsPage.PROFILES, "Switch automatically", "schedule triggers change profile wifi")
    add(SettingsPage.TRUST, "Trusted networks", "save current network home wifi bssid access point ssid gateway local subnet")
    add(SettingsPage.PROFILES, "Automations", "trigger delay activity history rules app foreground conditions")
    add(SettingsPage.PROFILES, "Edit profiles", "rename copy delete add new create")
    add(SettingsPage.PROTECTION, "Always-on VPN", "android reconnect")
    add(SettingsPage.PROTECTION, "Block connections without VPN", "kill switch killswitch android lockdown")
    add(SettingsPage.PROTECTION, "Protection audit", "outside vpn direct access rules dns backup failover timeline")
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
    add(SettingsPage.PERMISSIONS, "Wi-Fi name access", "location ssid background allow all the time")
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
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        OutlinedTextField(query, change,
            Modifier.widthIn(max = pageWidth()).fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp).focusRequester(focus),
            label = { Text("Search settings") }, singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            trailingIcon = if (query.isEmpty()) null else ({
                CompactAction("Clear search", Icons.Outlined.Clear) { change("") }
            }))
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
internal fun SettingsResults(
    query: String, history: HistoryState, customTheme: Boolean, open: (SettingsPage, String) -> Unit,
    notification: @Composable () -> Unit, tile: (@Composable () -> Unit)?,
) {
    val words = remember(query) { searchable(query).split(' ').filter { it.isNotEmpty() } }
    fun matches(index: String) = words.isNotEmpty() && words.all { it in index }
    val secure = LocalContext.current.getSystemService(KeyguardManager::class.java).isDeviceSecure
    val canClear = history.unsupportedVersion || history.completedCount > 0 || history.daily.isNotEmpty()
    val captures = history.completedCaptureBytes > 0
    val hits = remember(words, secure, customTheme, history.ready, canClear, captures) {
        availableSettings(secure, customTheme, history.ready, canClear, captures).filter { matches(it.index) }
    }
    val showNotification = matches("connection notification status android")
    val showTile = tile != null && matches("quick settings tile start stop shortcut")
    key(query) {
        Page {
            if (hits.isEmpty() && !showNotification && !showTile) Caption("No matching settings")
            else Panel {
                for (hit in hits) {
                    Line(hit.label, hit.page.title, hit.page.icon, { open(hit.page, hit.label) })
                }
                if (showNotification) notification()
                if (showTile) tile?.invoke()
            }
        }
    }
}
